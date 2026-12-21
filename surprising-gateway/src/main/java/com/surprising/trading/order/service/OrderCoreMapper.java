package com.surprising.trading.order.service;

import com.surprising.aeron.client.CoreCommandOutcome;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.exception.OrderCommandRejectedException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Pure protocol/view mapping and batch request validation helpers shared across order services. */
final class OrderCoreMapper {
    private OrderCoreMapper() {}

    static OrderResponse toOrder(CoreOrderStateView view) {
        return view == null ? null : requireOrder(view, "order query returned no order");
    }

    static OrderResponse requireOrder(CoreOrderStateView view, String message) {
        Guards.rejectStateIf(view == null, message);
        return new OrderResponse(
                view.orderId(),
                view.userId(),
                emptyToNullStatic(view.clientOrderId()),
                view.instrumentId(),
                OrderSide.valueOf(view.side().name()),
                OrderType.valueOf(view.orderType().name()),
                TimeInForce.valueOf(view.timeInForce().name()),
                view.priceTicks(),
                view.quantitySteps(),
                view.executedQuantitySteps(),
                view.remainingQuantitySteps(),
                MarginMode.valueOf(view.marginMode().name()),
                PositionSide.valueOf(view.positionSide().name()),
                view.makerFeeRatePpm(),
                view.takerFeeRatePpm(),
                view.reduceOnly(),
                view.postOnly(),
                status(view),
                null,
                Instant.ofEpochMilli(view.createdAtEpochMillis()),
                Instant.ofEpochMilli(view.updatedAtEpochMillis()),
                view.cumulativeFeeUnits(),
                view.getExecutedValueTicks(),
                view.getAveragePriceTicks());
    }

    static OrderResponse requireLocalOrder(CoreOrderStateView view, ProductLine productLine) {
        Guards.rejectStateIf(view == null, "lifecycle order query returned a missing order");
        Guards.rejectStateIf(
                view.productLine() != productLine,
                "lifecycle order product line does not match local core");
        return requireOrder(view, "lifecycle order missing");
    }

    static CoreOrderStateView commandOrder(CoreResponse response, long orderId) {
        CoreCommandResultView result = requireCommandResult(response);
        return result.orders().stream()
                .filter(value -> value.orderId() == orderId)
                .findFirst()
                .orElseThrow(() ->
                        new IllegalStateException("command response is missing order: " + orderId));
    }

    static CoreCommandResultView requireCommandResult(CoreResponse response) {
        if (response != null && response.status() == ResponseStatus.REJECTED) {
            throw new OrderCommandRejectedException(response.resultCode());
        }
        byte[] data = response == null ? null : response.data();
        Guards.rejectStateIf(
                data == null || data.length == 0, "command response is missing result payload");
        return CoreCommandResultCodec.decode(data);
    }

    static CoreResponse terminalResponse(OrderService.CommandExecution execution) {
        if (execution.outcome() instanceof CoreCommandOutcome.Terminal terminal) {
            return terminal.response();
        }
        if (execution.outcome() instanceof CoreCommandOutcome.ResultUnknown unknown) {
            throw new com.surprising.aeron.client.ResultUnknownException(
                    unknown.originalCommandId(), "Aeron command result is unknown");
        }
        throw new CoreCommandOutcome.NotAcceptedException(
                (CoreCommandOutcome.NotAccepted) execution.outcome());
    }

    static OrderCommandReceipt responseReceipt(
            ProductLine product,
            UUID id,
            List<Long> orderIds,
            CoreResultCode code,
            OrderCommandResult result) {
        String url = commandResultUrl(product, id);
        if (code == CoreResultCode.MATCHING_PENDING) {
            return new OrderCommandReceipt(
                    id,
                    "MATCHING_PENDING",
                    code.name(),
                    "matching pending",
                    url,
                    orderIds,
                    null,
                    null);
        }
        return new OrderCommandReceipt(
                id,
                "TERMINAL",
                code.name(),
                code == CoreResultCode.NONE ? "completed" : code.name(),
                url,
                orderIds,
                result,
                null);
    }

    static OrderCommandReceipt unknownReceipt(ProductLine product, UUID id, List<Long> orderIds) {
        return new OrderCommandReceipt(
                id,
                "RESULT_UNKNOWN",
                "RESULT_UNKNOWN",
                "command result is unknown",
                commandResultUrl(product, id),
                orderIds,
                null,
                null);
    }

    static OrderCommandReceipt rejectedReceipt(
            UUID id, List<Long> orderIds, CoreCommandOutcome.NotAccepted rejection) {
        String reason = rejection.reason().name();
        return new OrderCommandReceipt(
                id,
                "NOT_ACCEPTED",
                reason,
                reason,
                null,
                orderIds,
                null,
                rejection.rawOfferResult());
    }

    private static String commandResultUrl(ProductLine product, UUID id) {
        return OrderCommandReceipt.commandResultUrl(id) + "?productLine=" + product.name();
    }

    static OrderCommandResult decodeResult(
            OrderService.CommandKind kind, List<Long> prospectiveIds, byte[] data) {
        if (data == null || data.length == 0) {
            return null;
        }
        return switch (kind) {
            case PLACE, CANCEL -> {
                CoreCommandResultView result = CoreCommandResultCodec.decode(data);
                CoreOrderStateView order =
                        result.orders().stream()
                                .filter(value -> value.orderId() == prospectiveIds.getFirst())
                                .findFirst()
                                .orElse(null);
                yield order == null && !result.orders().isEmpty()
                        ? optionalOrder(result.orders().getFirst())
                        : optionalOrder(order);
            }
            case REPLACE, AMEND -> {
                CoreCommandResultView result = CoreCommandResultCodec.decode(data);
                CoreOrderStateView original =
                        result.orders().stream()
                                .filter(value -> value.orderId() == prospectiveIds.getFirst())
                                .findFirst()
                                .orElse(null);
                CoreOrderStateView replacement =
                        result.orders().stream()
                                .filter(value -> value.orderId() == prospectiveIds.getLast())
                                .findFirst()
                                .orElse(null);
                yield new AmendOrderResponse(
                        optionalOrder(original), optionalOrder(replacement), true, "order amended");
            }
            case PLACE_BATCH, CANCEL_BATCH -> {
                CoreOrderBatchResult batch = TradingOrderBatchCodec.decodeResult(data);
                List<OrderBatchItemResponse> items =
                        batch.items().stream()
                                .map(item ->
                                        new OrderBatchItemResponse(
                                                item.index(),
                                                item.status() == ResponseStatus.APPLIED,
                                                item.resultCode().name(),
                                                optionalOrder(item.order())))
                                .toList();
                int completed =
                        (int) items.stream().filter(OrderBatchItemResponse::success).count();
                yield new OrderBatchResponse(
                        items.size(), completed, items.size() - completed, items);
            }
            case AMEND_BATCH -> {
                CoreOrderBatchResult batch = TradingOrderBatchCodec.decodeResult(data);
                List<AmendOrderBatchItemResponse> items =
                        batch.items().stream()
                                .map(item ->
                                        new AmendOrderBatchItemResponse(
                                                item.index(),
                                                item.status() == ResponseStatus.APPLIED,
                                                item.resultCode().name(),
                                                item.order() == null
                                                        ? null
                                                        : new AmendOrderResponse(
                                                                null,
                                                                optionalOrder(item.order()),
                                                                true,
                                                                item.resultCode().name())))
                                .toList();
                int completed =
                        (int) items.stream().filter(AmendOrderBatchItemResponse::success).count();
                yield new AmendOrderBatchResponse(
                        items.size(), completed, items.size() - completed, items);
            }
        };
    }

    static OrderResponse optionalOrder(CoreOrderStateView view) {
        return view == null ? null : requireOrder(view, "order result is missing");
    }

    static long requireSingleUser(List<?> requests) {
        long userId = userId(requests.getFirst());
        if (userId <= 0L || requests.stream().anyMatch(request -> userId(request) != userId)) {
            throw new IllegalArgumentException("batch orders must belong to one positive user");
        }
        return userId;
    }

    static long userId(Object request) {
        return switch (request) {
            case PlaceOrderRequest value -> value.userId();
            case AmendOrderRequest value -> value.userId();
            case CancelOrderRequest value -> value.userId();
            default -> throw new IllegalArgumentException("unsupported order batch request");
        };
    }

    static OrderStatus status(CoreOrderStateView view) {
        if ("OPEN".equals(view.status())) {
            return view.executedQuantitySteps() == 0
                    ? OrderStatus.ACCEPTED
                    : OrderStatus.PARTIALLY_FILLED;
        }
        return OrderStatus.valueOf(view.status());
    }

    static String requireClientKey(String key, String name) {
        Guards.requireNonBlank(key, name + " is required");
        return key;
    }

    static String emptyToNullStatic(String value) {
        return Guards.isEmpty(value) ? null : value;
    }

    static CoreOrderSide side(OrderSide value) {
        return CoreOrderSide.valueOf(value.name());
    }

    static CoreMarginMode marginMode(MarginMode value) {
        return CoreMarginMode.valueOf(value.name());
    }

    static CorePositionSide positionSide(PositionSide value) {
        return CorePositionSide.valueOf(value.name());
    }

    static CoreOrderType orderType(OrderType value) {
        return CoreOrderType.valueOf(value.name());
    }

    static CoreTimeInForce timeInForce(TimeInForce value) {
        return CoreTimeInForce.valueOf(value.name());
    }
}
