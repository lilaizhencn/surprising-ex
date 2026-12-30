package com.surprising.trading.order.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.surprising.trading.api.model.GatewayTradingModels.BatchPlaceTriggerOrderRequest;
import com.surprising.trading.api.model.OrderResponse;
import com.surprising.trading.api.model.PlaceOrderRequest;
import com.surprising.trading.api.model.PlaceTriggerOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.trigger.service.TriggerOrderService;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class BracketOrderDispatcherTest {

    @Test
    void dispatchesAtomicOcoPairAsyncWhenBothTpAndSlArePresent() {
        var triggers = mock(TriggerOrderService.class);
        var request = mock(PlaceOrderRequest.class);
        var response = mock(OrderResponse.class);
        when(request.hasBracketOrders()).thenReturn(true);
        when(request.clientOrderId()).thenReturn("entry");
        when(request.side()).thenReturn(OrderSide.BUY);
        when(request.takeProfitPriceTicks()).thenReturn(110L);
        when(request.stopLossPriceTicks()).thenReturn(90L);
        when(request.tpSlPriceSource()).thenReturn(TriggerPriceSource.INDEX);
        when(response.executedQuantitySteps()).thenReturn(3L);
        when(response.status()).thenReturn(OrderStatus.FILLED);
        when(triggers.placeBatchAsync(any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("TP rejected")));

        assertDoesNotThrow(() -> new BracketOrderDispatcher(triggers).registerBracket(request, response));

        var captor = ArgumentCaptor.forClass(BatchPlaceTriggerOrderRequest.class);
        verify(triggers, times(1)).placeBatchAsync(captor.capture());
        verify(triggers, never()).place(any());
        var batch = captor.getValue();
        assertTrue(Boolean.TRUE.equals(batch.atomic()));
        assertEquals(2, batch.orders().size());
        var tp = batch.orders().getFirst();
        var sl = batch.orders().getLast();
        assertEquals(TriggerOrderType.TAKE_PROFIT, tp.triggerType());
        assertEquals(TriggerOrderType.STOP_LOSS, sl.triggerType());
        assertEquals(tp.ocoGroupId(), sl.ocoGroupId());
        assertEquals(TriggerPriceSource.INDEX, sl.priceSource());
        assertEquals(3L, sl.quantitySteps());
    }

    @Test
    @DisplayName("主订单即时成交时自动部署止盈和止损触发单")
    void shouldDeployBracketTriggersOnImmediateFill() {
        TriggerOrderService triggerService = mock(TriggerOrderService.class);
        BracketOrderDispatcher dispatcher = new BracketOrderDispatcher(triggerService);

        // 买单开多，入场价 50000，止盈 55000，止损 48000
        PlaceOrderRequest request =
                new PlaceOrderRequest(
                        1001L,
                        "client-001",
                        "BTC-USDT",
                        OrderSide.BUY,
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        500000L,
                        10L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        false,
                        false,
                        null,
                        550000L,
                        480000L,
                        TriggerPriceSource.MARK,
                        SelfTradePreventionMode.NONE);

        OrderResponse response =
                new OrderResponse(
                        12345L,
                        1001L,
                        "client-001",
                        "BTC-USDT",
                        OrderSide.BUY,
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        500000L,
                        10L,
                        10L,
                        0L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        100L,
                        200L,
                        false,
                        false,
                        OrderStatus.FILLED,
                        null,
                        Instant.now(),
                        Instant.now());

        dispatcher.registerBracket(request, response);

        ArgumentCaptor<BatchPlaceTriggerOrderRequest> captor =
                ArgumentCaptor.forClass(BatchPlaceTriggerOrderRequest.class);
        verify(triggerService, times(1)).placeBatchAsync(captor.capture());

        List<PlaceTriggerOrderRequest> placed = captor.getValue().orders();
        assertTrue(Boolean.TRUE.equals(captor.getValue().atomic()));
        assertEquals(2, placed.size());

        // 校验止盈单 (平仓方向应为 SELL)
        PlaceTriggerOrderRequest tp =
                placed.stream()
                        .filter(r -> r.triggerType() == TriggerOrderType.TAKE_PROFIT)
                        .findFirst()
                        .orElseThrow();
        assertEquals(OrderSide.SELL, tp.side());
        assertEquals(550000L, tp.triggerPriceTicks());
        assertEquals(10L, tp.quantitySteps());
        assertEquals(1001L, tp.userId());

        // 校验止损单 (平仓方向应为 SELL)
        PlaceTriggerOrderRequest sl =
                placed.stream()
                        .filter(r -> r.triggerType() == TriggerOrderType.STOP_LOSS)
                        .findFirst()
                        .orElseThrow();
        assertEquals(OrderSide.SELL, sl.side());
        assertEquals(480000L, sl.triggerPriceTicks());
        assertEquals(10L, sl.quantitySteps());
        assertEquals(1001L, sl.userId());

        // 校验两者归属同一个 OCO 组
        assertEquals(tp.ocoGroupId(), sl.ocoGroupId());
    }

    @Test
    @DisplayName("卖单开空即时成交时平仓方向为 BUY")
    void shouldDeployBracketTriggersForSellOrder() {
        TriggerOrderService triggerService = mock(TriggerOrderService.class);
        BracketOrderDispatcher dispatcher = new BracketOrderDispatcher(triggerService);

        // 卖单开空，入场价 50000，止盈 45000，止损 52000
        PlaceOrderRequest request =
                new PlaceOrderRequest(
                        1002L,
                        "client-002",
                        "BTC-USDT",
                        OrderSide.SELL,
                        OrderType.MARKET,
                        TimeInForce.IOC,
                        500000L,
                        5L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        false,
                        false,
                        null,
                        450000L,
                        520000L,
                        TriggerPriceSource.MARK,
                        SelfTradePreventionMode.NONE);

        OrderResponse response =
                new OrderResponse(
                        12346L,
                        1002L,
                        "client-002",
                        "BTC-USDT",
                        OrderSide.SELL,
                        OrderType.MARKET,
                        TimeInForce.IOC,
                        500000L,
                        5L,
                        5L,
                        0L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        100L,
                        200L,
                        false,
                        false,
                        OrderStatus.FILLED,
                        null,
                        Instant.now(),
                        Instant.now());

        dispatcher.registerBracket(request, response);

        ArgumentCaptor<BatchPlaceTriggerOrderRequest> captor =
                ArgumentCaptor.forClass(BatchPlaceTriggerOrderRequest.class);
        verify(triggerService, times(1)).placeBatchAsync(captor.capture());

        for (PlaceTriggerOrderRequest trigger : captor.getValue().orders()) {
            assertEquals(OrderSide.BUY, trigger.side());
            assertEquals(5L, trigger.quantitySteps());
        }
    }

    @Test
    @DisplayName("64字符极限 clientOrderId 派生出的 ocoGroupId 与止盈止损 clientOrderId 不超过 64 字符")
    void shouldBoundDerivedIdsWithin64CharsForMaxLengthClientOrderId() {
        TriggerOrderService triggerService = mock(TriggerOrderService.class);
        BracketOrderDispatcher dispatcher = new BracketOrderDispatcher(triggerService);

        String maxClientId = "c".repeat(64);
        PlaceOrderRequest request =
                new PlaceOrderRequest(
                        1003L,
                        maxClientId,
                        "BTC-USDT",
                        OrderSide.BUY,
                        OrderType.MARKET,
                        TimeInForce.IOC,
                        500000L,
                        2L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        false,
                        false,
                        null,
                        550000L,
                        480000L,
                        TriggerPriceSource.MARK,
                        SelfTradePreventionMode.EXPIRE_MAKER);

        OrderResponse response =
                new OrderResponse(
                        12347L,
                        1003L,
                        maxClientId,
                        "BTC-USDT",
                        OrderSide.BUY,
                        OrderType.MARKET,
                        TimeInForce.IOC,
                        500000L,
                        2L,
                        2L,
                        0L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        100L,
                        200L,
                        false,
                        false,
                        OrderStatus.FILLED,
                        null,
                        Instant.now(),
                        Instant.now());

        dispatcher.registerBracket(request, response);

        ArgumentCaptor<BatchPlaceTriggerOrderRequest> captor =
                ArgumentCaptor.forClass(BatchPlaceTriggerOrderRequest.class);
        verify(triggerService, times(1)).placeBatchAsync(captor.capture());

        for (PlaceTriggerOrderRequest trigger : captor.getValue().orders()) {
            assertTrue(
                    trigger.clientTriggerOrderId().length() <= 64,
                    "clientTriggerOrderId exceeded 64 chars: " + trigger.clientTriggerOrderId());
            assertTrue(
                    trigger.ocoGroupId().length() <= 64,
                    "ocoGroupId exceeded 64 chars: " + trigger.ocoGroupId());
        }
    }
}
