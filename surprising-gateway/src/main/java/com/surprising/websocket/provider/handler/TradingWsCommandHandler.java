package com.surprising.websocket.provider.handler;

import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.PlaceOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.controller.TradingControllerSupport;
import com.surprising.trading.order.exception.OrderCommandRejectedException;
import com.surprising.trading.order.service.OrderService;
import com.surprising.websocket.api.model.WsApiModels.WsServerMessage;
import com.surprising.websocket.provider.session.ClientConnection;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * WebSocket 异步交易通道处理器：承接 {@code order.place} / {@code order.cancel} / {@code order.amend}
 * 指令，非阻塞派发给对应产品线的 {@link OrderService} 异步接口，并在 Aeron Core 返回终态后按请求 {@code id} 原路推送回执。
 */
@Component
@Slf4j
public class TradingWsCommandHandler {
    private static final int MAX_ID_LENGTH = 64;
    private final ObjectMapper objectMapper;
    private final GatewayProductServices products;

    public TradingWsCommandHandler(ObjectMapper objectMapper, GatewayProductServices products) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.products = Objects.requireNonNull(products, "products");
    }

    public void handle(ClientConnection connection, JsonNode envelope) {
        String id = envelope.path("id").asString("");
        String op = envelope.path("op").asString("").trim().toLowerCase(Locale.ROOT);
        ProductLine productLine = null;
        Long authUserId = connection.authenticatedUserId();
        try {
            Guards.rejectIf(authUserId == null || authUserId <= 0, "authentication required");
            Guards.rejectIf(
                    id.isBlank() || id.length() > MAX_ID_LENGTH,
                    "websocket trading command id is required");
            String productRaw = envelope.path("productLine").asString("");
            Guards.rejectIf(productRaw.isBlank(), "productLine is required");
            productLine = ProductLine.requireExternalCode(productRaw);
            JsonNode rawData = envelope.get("data");
            Guards.rejectIf(
                    rawData == null || !rawData.isObject(),
                    "websocket trading command data must be an object");
            ObjectNode boundData = bindAuthenticatedUser((ObjectNode) rawData, authUserId);
            OrderService orderService = products.service(productLine, OrderService.class);
            CompletionStage<OrderCommandReceipt> stage =
                    switch (op) {
                        case "order.place" ->
                                orderService.placeCommandAsync(
                                        objectMapper.treeToValue(
                                                boundData, PlaceOrderRequest.class));
                        case "order.cancel" ->
                                orderService.cancelCommandAsync(
                                        objectMapper.treeToValue(
                                                boundData, CancelOrderRequest.class));
                        case "order.amend" ->
                                orderService.amendCommandAsync(
                                        objectMapper.treeToValue(
                                                boundData, AmendOrderRequest.class));
                        default ->
                                throw new IllegalArgumentException(
                                        "unsupported websocket trading op: " + op);
                    };
            ProductLine targetProduct = productLine;
            stage.whenComplete((receipt, failure) ->
                    deliverOutcome(connection, id, targetProduct, authUserId, receipt, failure));
        } catch (RuntimeException failure) {
            sendError(connection, id, productLine, authUserId, failure);
        }
    }

    private ObjectNode bindAuthenticatedUser(ObjectNode rawData, long authUserId) {
        ObjectNode copy = rawData.deepCopy();
        JsonNode userNode = copy.get("userId");
        if (userNode != null && !userNode.isNull()) {
            long requestedUserId = parsePositiveUserId(userNode);
            Guards.rejectIf(
                    requestedUserId != authUserId, "userId does not match authenticated user");
        }
        copy.put("userId", authUserId);
        return copy;
    }

    private static long parsePositiveUserId(JsonNode node) {
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        String text = node.asString("").trim();
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("invalid userId");
        }
    }

    private void deliverOutcome(
            ClientConnection connection,
            String id,
            ProductLine productLine,
            long authUserId,
            OrderCommandReceipt receipt,
            Throwable failure) {
        if (!connection.isOpen()) {
            log.debug(
                    "ws.trading.drop session={} id={} productLine={} reason=closed",
                    connection.id(),
                    id,
                    productLine);
            return;
        }
        if (failure != null) {
            sendError(connection, id, productLine, authUserId, unwrap(failure));
            return;
        }
        int httpStatus = TradingControllerSupport.commandResponse(receipt).getStatusCode().value();
        if (httpStatus >= 400) {
            Map<String, Object> errorPayload = new LinkedHashMap<>();
            errorPayload.put("code", receipt.code());
            errorPayload.put("httpStatus", httpStatus);
            errorPayload.put(
                    "message", receipt.message() != null ? receipt.message() : receipt.code());
            errorPayload.put("receipt", receipt);
            sendFrame(
                    connection,
                    new WsServerMessage(
                            "order.error",
                            id,
                            null,
                            null,
                            null,
                            authUserId,
                            productLine,
                            errorPayload,
                            String.valueOf(errorPayload.get("message")),
                            Instant.now()));
            return;
        }
        sendFrame(
                connection,
                new WsServerMessage(
                        "order.result",
                        id,
                        null,
                        null,
                        null,
                        authUserId,
                        productLine,
                        receipt,
                        null,
                        Instant.now()));
    }

    private void sendError(
            ClientConnection connection,
            String id,
            ProductLine productLine,
            Long authUserId,
            Throwable cause) {
        if (!connection.isOpen()) {
            return;
        }
        int httpStatus;
        String code;
        String message = cause.getMessage() != null ? cause.getMessage() : "order command failed";
        if (cause instanceof OrderCommandRejectedException rejected) {
            httpStatus = 409;
            code = rejected.code().name();
        } else if (cause instanceof IllegalArgumentException) {
            httpStatus = "authentication required".equals(message) ? 401 : 400;
            code = httpStatus == 401 ? "UNAUTHORIZED" : "BAD_REQUEST";
        } else if (cause instanceof IllegalStateException) {
            httpStatus = 409;
            code = "CONFLICT";
        } else {
            httpStatus = 500;
            code = "INTERNAL_ERROR";
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        data.put("httpStatus", httpStatus);
        data.put("message", message);
        sendFrame(
                connection,
                new WsServerMessage(
                        "order.error",
                        id.isBlank() ? null : id,
                        null,
                        null,
                        null,
                        authUserId,
                        productLine,
                        data,
                        message,
                        Instant.now()));
    }

    private void sendFrame(ClientConnection connection, WsServerMessage message) {
        try {
            connection.send(objectMapper.writeValueAsString(message));
        } catch (RuntimeException failure) {
            log.warn(
                    "ws.trading.send.failed session={} id={} op={}",
                    connection.id(),
                    message.id(),
                    message.op(),
                    failure);
        }
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
