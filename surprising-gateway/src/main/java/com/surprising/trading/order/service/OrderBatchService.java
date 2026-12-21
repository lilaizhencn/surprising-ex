package com.surprising.trading.order.service;

import static com.surprising.trading.order.service.OrderCoreMapper.requireClientKey;
import static com.surprising.trading.order.service.OrderCoreMapper.requireSingleUser;
import static com.surprising.trading.order.service.OrderCoreMapper.timeInForce;

import com.surprising.aeron.client.CoreCommandOutcome;
import com.surprising.aeron.protocol.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.model.StableOrderIdentity;
import java.util.*;
import java.util.concurrent.CompletionStage;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class OrderBatchService {
    private static final int MAX_CANCEL_BATCH_SIZE = CancelOrderBatchCommand.MAX_ORDERS;
    private final OrderService orders;
    private final OrderQueryService queries;

    public CompletionStage<OrderCommandReceipt> placeBatchCommandAsync(
            BatchPlaceOrderRequest request) {
        List<PlaceOrderRequest> prepared = prepareBatchOrders(request);
        orders.requireAeron();
        return orders.submitAsync(preparePlaceBatch(request.batchKey(), prepared))
                .thenApply(orders::receipt);
    }

    public CompletionStage<OrderCommandReceipt> amendBatchCommandAsync(
            BatchAmendOrdersRequest request) {
        List<AmendOrderRequest> normalized = prepareAmendOrders(request);
        orders.requireAeron();
        return orders.submitAsync(prepareAmendBatch(request.batchKey(), normalized))
                .thenApply(orders::receipt);
    }

    public CompletionStage<OrderCommandReceipt> cancelBatchCommandAsync(
            BatchCancelOrdersRequest request) {
        return orders.submitAsync(prepareCancelBatch(request)).thenApply(orders::receipt);
    }

    private OrderBatchResponse cancelBatch(BatchCancelOrdersRequest request) {
        var receipt = orders.receipt(orders.submit(prepareCancelBatch(request)));
        if (receipt.result() instanceof OrderBatchResponse result) {
            return result;
        }
        if ("RESULT_UNKNOWN".equals(receipt.code())) {
            throw new com.surprising.aeron.client.ResultUnknownException(
                    receipt.commandId(), receipt.message());
        }
        if ("NOT_ACCEPTED".equals(receipt.outcome())) {
            throw new CoreCommandOutcome.NotAcceptedException(
                    new CoreCommandOutcome.NotAccepted(
                            CoreCommandOutcome.NotAcceptedReason.valueOf(receipt.code()),
                            receipt.rawOfferResult() == null ? 0L : receipt.rawOfferResult()));
        }
        throw new IllegalStateException(receipt.code() + ": batch result is unavailable");
    }

    public OrderBatchResponse cancelOpenOrders(CancelOpenOrdersRequest request) {
        Guards.requireNonNull(request, "cancel open orders request is required");
        Guards.rejectIf(request.userId() <= 0, "userId must be positive");
        int limit = request.limit() == null ? 1000 : request.limit();
        Guards.rejectIf(limit < 1 || limit > 1000, "limit must be in [1, 1000]");
        String instrumentId =
                Guards.isBlank(request.instrumentId())
                        ? null
                        : OrderRequestNormalizer.normalizeInstrumentId(request.instrumentId());
        List<OrderResponse> open =
                queries.activeOpenOrders(
                        orders.currentProductLine(), request.userId(), instrumentId, limit);
        orders.requireAeron();
        List<CancelOrderRequest> requests =
                open.stream()
                        .map(order -> new CancelOrderRequest(request.userId(), order.orderId()))
                        .toList();
        return orderBatchResponse(cancelOrderChunks(requests));
    }

    /** 定时撤单从所属 Core 读取本批目标，完成判断不依赖公开查询投影的进度。 */
    OrderBatchResponse cancelTimerOrders(long userId, String instrumentId, int limit) {
        List<CancelOrderRequest> requests =
                queries.openOrdersFromCore(userId, instrumentId, 0, limit).stream()
                        .map(order -> new CancelOrderRequest(userId, order.orderId()))
                        .toList();
        return orderBatchResponse(cancelOrderChunks(requests));
    }

    List<OrderBatchItemResponse> cancelOrderChunks(List<CancelOrderRequest> requests) {
        if (requests.isEmpty()) {
            return List.of();
        }
        Map<Long, List<IndexedCancelRequest>> requestsByUser = new LinkedHashMap<>();
        for (int index = 0; index < requests.size(); index++) {
            CancelOrderRequest request = requests.get(index);
            OrderRequestNormalizer.validateCancelRequest(request);
            requestsByUser
                    .computeIfAbsent(request.userId(), ignored -> new ArrayList<>())
                    .add(new IndexedCancelRequest(index, request));
        }
        List<OrderBatchItemResponse> results = new ArrayList<>(requests.size());
        for (List<IndexedCancelRequest> userRequests : requestsByUser.values()) {
            for (int start = 0; start < userRequests.size(); start += MAX_CANCEL_BATCH_SIZE) {
                List<IndexedCancelRequest> chunk =
                        userRequests.subList(
                                start,
                                Math.min(start + MAX_CANCEL_BATCH_SIZE, userRequests.size()));
                List<CancelOrderRequest> chunkRequests =
                        chunk.stream().map(IndexedCancelRequest::request).toList();
                OrderBatchResponse response;
                try {
                    response = cancelBatch(new BatchCancelOrdersRequest(chunkRequests));
                } catch (RuntimeException exception) {
                    response = failedCancelBatch(chunkRequests, exception.getMessage());
                }
                OrderBatchItemResponse[] byIndex = new OrderBatchItemResponse[chunk.size()];
                for (OrderBatchItemResponse value : response.results()) {
                    if (value != null
                            && value.index() >= 0
                            && value.index() < byIndex.length
                            && byIndex[value.index()] == null) {
                        byIndex[value.index()] = value;
                    }
                }
                for (int localIndex = 0; localIndex < chunk.size(); localIndex++) {
                    IndexedCancelRequest indexed = chunk.get(localIndex);
                    OrderBatchItemResponse item = byIndex[localIndex];
                    if (item == null) {
                        item =
                                new OrderBatchItemResponse(
                                        localIndex,
                                        false,
                                        "batch cancellation result is missing",
                                        null);
                    }
                    results.add(
                            new OrderBatchItemResponse(
                                    indexed.index(), item.success(), item.message(), item.order()));
                }
            }
        }
        results.sort(Comparator.comparingInt(OrderBatchItemResponse::index));
        return List.copyOf(results);
    }

    private List<PlaceOrderRequest> prepareBatchOrders(BatchPlaceOrderRequest request) {
        Guards.requireNonNull(request, "place batch request is required");
        OrderRequestNormalizer.requireBatchSize(
                request.orders().size(), PlaceOrderBatchCommand.MAX_ORDERS, "orders");
        List<PlaceOrderRequest> prepared = new ArrayList<>(request.orders().size());
        for (PlaceOrderRequest order : request.orders()) {
            prepared.add(orders.prepareOrder(order));
        }
        return prepared;
    }

    private List<AmendOrderRequest> prepareAmendOrders(BatchAmendOrdersRequest request) {
        Guards.requireNonNull(request, "amend batch request is required");
        OrderRequestNormalizer.requireBatchSize(
                request.orders().size(), AmendOrderBatchCommand.MAX_ORDERS, "orders");
        return request.orders().stream().map(OrderRequestNormalizer::normalizeAmend).toList();
    }

    private OrderService.PreparedCommand prepareCancelBatch(BatchCancelOrdersRequest request) {
        Guards.requireNonNull(request, "cancel batch request is required");
        OrderRequestNormalizer.requireBatchSize(
                request.orders().size(), CancelOrderBatchCommand.MAX_ORDERS, "orders");
        request.orders().forEach(OrderRequestNormalizer::validateCancelRequest);
        orders.requireAeron();
        String batchKey = request.batchKey();
        var requests = request.orders();
        requireClientKey(batchKey, "batchKey");
        ProductLine productLine = orders.configuredProductLine();
        long userId = requireSingleUser(requests);
        List<CancelOrderCommand> commands =
                requests.stream().map(order -> new CancelOrderCommand(order.orderId())).toList();
        List<Long> prospectiveIds = requests.stream().map(CancelOrderRequest::orderId).toList();
        UUID commandId =
                StableOrderIdentity.batchCommandId(productLine, userId, "cancel", batchKey);
        byte[] payload =
                TradingOrderBatchCodec.encodeCancelOrderBatch(
                        new CancelOrderBatchCommand(commands));
        return new OrderService.PreparedCommand(
                CoreMessageType.CANCEL_ORDER_BATCH,
                commandId,
                userId,
                payload,
                prospectiveIds,
                OrderService.CommandKind.CANCEL_BATCH);
    }

    private OrderService.PreparedCommand preparePlaceBatch(
            String batchKey, List<PlaceOrderRequest> requests) {
        requireClientKey(batchKey, "batchKey");
        ProductLine productLine = orders.configuredProductLine();
        long userId = requireSingleUser(requests);
        List<PlaceOrderCommand> commands = new ArrayList<>(requests.size());
        List<Long> prospectiveIds = new ArrayList<>(requests.size());
        for (PlaceOrderRequest request : requests) {
            String clientOrderId = requireClientKey(request.clientOrderId(), "clientOrderId");
            long orderId = StableOrderIdentity.orderId(productLine, userId, clientOrderId);
            prospectiveIds.add(orderId);
            commands.add(orders.buildPlaceCommand(orderId, request));
        }
        UUID commandId = StableOrderIdentity.batchCommandId(productLine, userId, "place", batchKey);
        byte[] payload =
                TradingOrderBatchCodec.encodePlaceOrderBatch(new PlaceOrderBatchCommand(commands));
        return new OrderService.PreparedCommand(
                CoreMessageType.PLACE_ORDER_BATCH,
                commandId,
                userId,
                payload,
                prospectiveIds,
                OrderService.CommandKind.PLACE_BATCH);
    }

    private OrderService.PreparedCommand prepareAmendBatch(
            String batchKey, List<AmendOrderRequest> requests) {
        requireClientKey(batchKey, "batchKey");
        ProductLine productLine = orders.configuredProductLine();
        long userId = requireSingleUser(requests);
        List<AmendOrderCommand> commands = new ArrayList<>(requests.size());
        List<Long> prospectiveIds = new ArrayList<>(requests.size());
        for (AmendOrderRequest request : requests) {
            String clientOrderId = requireClientKey(request.newClientOrderId(), "newClientOrderId");
            long replacementOrderId =
                    StableOrderIdentity.replacementOrderId(productLine, userId, clientOrderId);
            prospectiveIds.add(replacementOrderId);
            commands.add(
                    new AmendOrderCommand(
                            request.orderId(),
                            replacementOrderId,
                            clientOrderId,
                            request.priceTicks(),
                            request.quantitySteps(),
                            request.timeInForce() == null
                                    ? null
                                    : timeInForce(request.timeInForce()),
                            request.postOnly()));
        }
        UUID commandId = StableOrderIdentity.batchCommandId(productLine, userId, "amend", batchKey);
        byte[] payload =
                TradingOrderBatchCodec.encodeAmendOrderBatch(new AmendOrderBatchCommand(commands));
        return new OrderService.PreparedCommand(
                CoreMessageType.AMEND_ORDER_BATCH,
                commandId,
                userId,
                payload,
                prospectiveIds,
                OrderService.CommandKind.AMEND_BATCH);
    }

    private OrderBatchResponse orderBatchResponse(List<OrderBatchItemResponse> results) {
        int completed = (int) results.stream().filter(OrderBatchItemResponse::success).count();
        return new OrderBatchResponse(
                results.size(), completed, results.size() - completed, results);
    }

    private OrderBatchResponse failedCancelBatch(
            List<CancelOrderRequest> requests, String message) {
        String reason = Guards.isBlank(message) ? "batch cancellation failed" : message;
        List<OrderBatchItemResponse> results = new ArrayList<>(requests.size());
        for (int index = 0; index < requests.size(); index++) {
            results.add(new OrderBatchItemResponse(index, false, reason, null));
        }
        return new OrderBatchResponse(results.size(), 0, results.size(), results);
    }

    private record IndexedCancelRequest(int index, CancelOrderRequest request) {}
}
