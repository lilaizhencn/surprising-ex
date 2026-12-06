package com.surprising.websocket.provider.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.surprising.aeron.protocol.CoreResultCode;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.PlaceOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.exception.OrderCommandRejectedException;
import com.surprising.trading.order.service.OrderService;
import com.surprising.websocket.provider.session.ClientConnection;
import com.surprising.websocket.provider.session.WsTransportSession;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class TradingWsCommandHandlerTest {
    private final ObjectMapper json = new ObjectMapper();
    private final GatewayProductServices products = mock(GatewayProductServices.class);
    private final OrderService orderService = mock(OrderService.class);
    private final TradingWsCommandHandler handler = new TradingWsCommandHandler(json, products);
    private final List<String> sentFrames = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        when(products.service(any(ProductLine.class), eq(OrderService.class)))
                .thenReturn(orderService);
    }

    @Test
    void placeOrderCompletesAsynchronouslyWithoutBlocking() throws Exception {
        CompletableFuture<OrderCommandReceipt> pending = new CompletableFuture<>();
        when(orderService.placeCommandAsync(any(PlaceOrderRequest.class))).thenReturn(pending);

        ClientConnection connection = authenticatedConnection(42L);
        String payload =
                """
                {
                  "op": "order.place",
                  "id": "ws-ord-1",
                  "productLine": "LINEAR_PERPETUAL",
                  "data": {
                    "clientOrderId": "cli-1",
                    "instrumentId": "15001",
                    "side": "BUY",
                    "orderType": "LIMIT",
                    "timeInForce": "GTC",
                    "priceTicks": 100,
                    "quantitySteps": 1,
                    "marginMode": "CROSS",
                    "positionSide": "NET",
                    "reduceOnly": false,
                    "postOnly": false,
                    "takeProfitPriceTicks": 0,
                    "stopLossPriceTicks": 0
                  }
                }
                """;

        handler.handle(connection, json.readTree(payload));

        // 异步调用：Core 尚未返回前不发任何帧，WS 线程立即返回
        assertThat(sentFrames).isEmpty();
        ArgumentCaptor<PlaceOrderRequest> captor = ArgumentCaptor.forClass(PlaceOrderRequest.class);
        verify(orderService).placeCommandAsync(captor.capture());
        assertThat(captor.getValue().userId()).isEqualTo(42L);

        UUID commandId = UUID.randomUUID();
        OrderCommandReceipt receipt =
                new OrderCommandReceipt(
                        commandId,
                        "TERMINAL",
                        "NONE",
                        "ok",
                        OrderCommandReceipt.commandResultUrl(commandId),
                        List.of(999L),
                        null,
                        null);
        pending.complete(receipt);

        assertThat(sentFrames).hasSize(1);
        JsonNode reply = json.readTree(sentFrames.getFirst());
        assertThat(reply.path("op").asString()).isEqualTo("order.result");
        assertThat(reply.path("id").asString()).isEqualTo("ws-ord-1");
        assertThat(reply.path("productLine").asString()).isEqualTo("LINEAR_PERPETUAL");
        assertThat(reply.path("data").path("commandId").asString()).isEqualTo(commandId.toString());
        assertThat(reply.path("data").path("prospectiveOrderIds").get(0).asLong()).isEqualTo(999L);
    }

    @Test
    void cancelAndAmendRouteToProductLine() throws Exception {
        UUID cancelCmdId = UUID.randomUUID();
        when(orderService.cancelCommandAsync(any(CancelOrderRequest.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(
                                new OrderCommandReceipt(
                                        cancelCmdId,
                                        "TERMINAL",
                                        "NONE",
                                        "canceled",
                                        OrderCommandReceipt.commandResultUrl(cancelCmdId),
                                        List.of(777L),
                                        null,
                                        null)));

        ClientConnection connection = authenticatedConnection(88L);
        String cancelFrame =
                """
                {
                  "op": "order.cancel",
                  "id": "ws-cxl-1",
                  "productLine": "SPOT",
                  "data": { "orderId": 777 }
                }
                """;
        handler.handle(connection, json.readTree(cancelFrame));

        verify(products).service(ProductLine.SPOT, OrderService.class);
        assertThat(sentFrames).hasSize(1);
        JsonNode reply = json.readTree(sentFrames.getFirst());
        assertThat(reply.path("op").asString()).isEqualTo("order.result");
        assertThat(reply.path("id").asString()).isEqualTo("ws-cxl-1");
    }

    @Test
    void rejectsUnauthenticatedOrMismatchedUser() throws Exception {
        ClientConnection unauth = unauthenticatedConnection();
        handler.handle(
                unauth,
                json.readTree(
                        """
                        {"op":"order.cancel","id":"ws-unauth","productLine":"SPOT","data":{"orderId":1}}
                        """));
        assertThat(sentFrames).hasSize(1);
        JsonNode unauthReply = json.readTree(sentFrames.getFirst());
        assertThat(unauthReply.path("op").asString()).isEqualTo("order.error");
        assertThat(unauthReply.path("id").asString()).isEqualTo("ws-unauth");
        assertThat(unauthReply.path("data").path("httpStatus").asInt()).isEqualTo(401);
        verifyNoInteractions(orderService);

        sentFrames.clear();
        ClientConnection authed = authenticatedConnection(42L);
        handler.handle(
                authed,
                json.readTree(
                        """
                        {"op":"order.cancel","id":"ws-forged","productLine":"SPOT","data":{"userId":99,"orderId":1}}
                        """));
        assertThat(sentFrames).hasSize(1);
        JsonNode forgedReply = json.readTree(sentFrames.getFirst());
        assertThat(forgedReply.path("op").asString()).isEqualTo("order.error");
        assertThat(forgedReply.path("data").path("httpStatus").asInt()).isEqualTo(400);
        verifyNoInteractions(orderService);
    }

    @Test
    void deliversAsyncCoreRejectionAsOrderErrorWithOriginalId() throws Exception {
        CompletableFuture<OrderCommandReceipt> failed = new CompletableFuture<>();
        when(orderService.cancelCommandAsync(any(CancelOrderRequest.class))).thenReturn(failed);

        ClientConnection connection = authenticatedConnection(42L);
        handler.handle(
                connection,
                json.readTree(
                        """
                        {"op":"order.cancel","id":"ws-rej-1","productLine":"LINEAR_PERPETUAL","data":{"orderId":123}}
                        """));
        failed.completeExceptionally(
                new OrderCommandRejectedException(CoreResultCode.INSUFFICIENT_BALANCE));

        assertThat(sentFrames).hasSize(1);
        JsonNode reply = json.readTree(sentFrames.getFirst());
        assertThat(reply.path("op").asString()).isEqualTo("order.error");
        assertThat(reply.path("id").asString()).isEqualTo("ws-rej-1");
        assertThat(reply.path("data").path("httpStatus").asInt()).isEqualTo(409);
        assertThat(reply.path("data").path("code").asString()).isEqualTo("INSUFFICIENT_BALANCE");
    }

    private ClientConnection authenticatedConnection(long userId) {
        return new ClientConnection(mockSession(), userId);
    }

    private ClientConnection unauthenticatedConnection() {
        return new ClientConnection(mockSession(), null);
    }

    private WsTransportSession mockSession() {
        WsTransportSession session = mock(WsTransportSession.class);
        when(session.id()).thenReturn("sess-1");
        when(session.isOpen()).thenReturn(true);
        when(session.sendText(anyString()))
                .thenAnswer(inv -> {
                    sentFrames.add(inv.getArgument(0));
                    return true;
                });
        when(session.sendBatch(anyList()))
                .thenAnswer(inv -> {
                    List<String> batch = inv.getArgument(0);
                    sentFrames.addAll(batch);
                    return true;
                });
        return session;
    }
}
